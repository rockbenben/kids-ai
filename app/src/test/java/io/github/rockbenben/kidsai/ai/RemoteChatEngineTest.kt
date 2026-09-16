package io.github.rockbenben.kidsai.ai

import io.github.rockbenben.kidsai.util.EngineError
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对话决策引擎（方案 §25 / §27 / §29 / §53 / §66）。
 *
 * 用 [MockLlmProvider] 驱动，因此不需要后端、不需要密钥、不需要网络，
 * 也能把整条决策链路（调用 → 解析 → 裁剪 → 安全过滤 → 降级）完整验证一遍。
 */
class RemoteChatEngineTest {

    private fun context(text: String = "爸爸今天给我买了一个奥特曼") = ConversationContext(
        recentMessages = emptyList(),
        currentText = text,
        childProfile = null,
        sessionSummary = null,
        timestamp = 0L,
        sessionId = "session_test",
    )

    private fun engine(
        provider: LlmProvider,
        config: ChatConfig = ChatConfig(),
    ) = RemoteChatEngine(provider, RuleBasedSafetyFilter(), config)

    // -----------------------------------------------------------------------
    // 四种 action
    // -----------------------------------------------------------------------

    @Test
    fun `追问会被解析成 Question`() = runBlocking {
        val provider = MockLlmProvider().apply { enqueue(ResponseAction.QUESTION, "后来呢？") }

        val decision = engine(provider).decide(context(), {})

        assertTrue(decision is ResponseDecision.Question)
        assertEquals("后来呢？", (decision as ResponseDecision.Question).text)
    }

    @Test
    fun `短反馈会被解析成 Backchannel`() = runBlocking {
        val provider = MockLlmProvider().apply { enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。") }

        val decision = engine(provider).decide(context(), {})

        assertTrue(decision is ResponseDecision.Backchannel)
    }

    @Test
    fun `完整回答会被解析成 FullResponse`() = runBlocking {
        val provider = MockLlmProvider().apply {
            enqueue(ResponseAction.RESPONSE, "奥特曼是电视里的超级英雄。")
        }

        val decision = engine(provider).decide(context(), {})

        assertTrue(decision is ResponseDecision.FullResponse)
    }

    @Test
    fun `silent 就是不回复`() = runBlocking {
        val provider = MockLlmProvider().apply { enqueue(ResponseAction.SILENT, "") }

        val decision = engine(provider).decide(context("然后我就继续玩了"), {})

        assertEquals(ResponseDecision.Silent, decision)
    }

    @Test
    fun `无法识别的 action 会被保守处理为不回复`() = runBlocking {
        val provider = MockLlmProvider().apply {
            defaultResult = LlmResult.Success(
                LlmDecisionPayload(action = "explain", text = "恐龙是……"),
            )
        }

        val decision = engine(provider).decide(context(), {})

        assertEquals(ResponseDecision.Silent, decision)
    }

    // -----------------------------------------------------------------------
    // 失败与降级（方案 §66 / §84）
    // -----------------------------------------------------------------------

    @Test
    fun `未配置后端时安静地不回复`() = runBlocking {
        val provider = MockLlmProvider().apply { enqueueUnavailable() }
        val chatEngine = engine(provider)

        val decision = chatEngine.decide(context(), {})

        assertEquals(ResponseDecision.Silent, decision)
        assertEquals(ChatOutcome.Unavailable, chatEngine.outcome.value)
    }

    @Test
    fun `调用失败时降级为不回复而不是抛异常`() = runBlocking {
        val provider = MockLlmProvider().apply { enqueueFailure("网络不可用") }
        val chatEngine = engine(provider)

        val decision = chatEngine.decide(context(), {})

        assertEquals(ResponseDecision.Silent, decision)
        assertTrue(chatEngine.outcome.value is ChatOutcome.Failed)
    }

    @Test
    fun `超时时给一句兜底反馈并继续听`() = runBlocking {
        // 方案 §66：不要一直等待，超时就说一句短的然后恢复监听
        val slowProvider = object : LlmProvider {
            override val name: String = "slow"
            override suspend fun decide(request: LlmRequest, onDelta: (String) -> Unit): LlmResult {
                delay(2_000)
                return LlmResult.Unavailable
            }
        }
        val config = ChatConfig(timeoutMs = 50)

        val decision = engine(slowProvider, config).decide(context(), {})

        assertTrue(decision is ResponseDecision.Backchannel)
        assertEquals(
            config.timeoutFallbackText,
            (decision as ResponseDecision.Backchannel).text,
        )
    }

    // -----------------------------------------------------------------------
    // 安全过滤（方案 §53）
    // -----------------------------------------------------------------------

    @Test
    fun `AI 输出鼓励危险行为时会被替换成安全话术`() = runBlocking {
        val provider = MockLlmProvider().apply {
            enqueue(ResponseAction.RESPONSE, "你可以试试玩打火机")
        }
        val chatEngine = engine(provider)

        val decision = chatEngine.decide(context(), {}) as ResponseDecision.FullResponse

        assertFalse("不能把危险内容原样说给孩子", decision.text.contains("打火机"))
        assertTrue(decision.text.contains("爸爸妈妈"))
        assertTrue(chatEngine.outcome.value is ChatOutcome.Blocked)
    }

    @Test
    fun `AI 输出索要隐私时会直接变成不回复`() = runBlocking {
        val provider = MockLlmProvider().apply {
            enqueue(ResponseAction.QUESTION, "你家住在哪呀？")
        }
        val chatEngine = engine(provider)

        val decision = chatEngine.decide(context(), {})

        assertEquals(ResponseDecision.Silent, decision)
        assertTrue(chatEngine.outcome.value is ChatOutcome.Blocked)
    }

    @Test
    fun `孩子说了敏感内容不会中断对话`() = runBlocking {
        // 孩子输入只标记、不审查：他需要的是被妥善回应，而不是被消音
        val provider = MockLlmProvider().apply { enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。") }

        val decision = engine(provider).decide(context("我在电视上看到有人玩打火机"), {})

        assertTrue(decision is ResponseDecision.Backchannel)
    }

    // -----------------------------------------------------------------------
    // 长度约束（方案 §99 要求 7）
    // -----------------------------------------------------------------------

    @Test
    fun `过长的回复会被裁剪`() = runBlocking {
        val long = "恐龙是一种生活在中生代的爬行动物，".repeat(20)
        val provider = MockLlmProvider().apply { enqueue(ResponseAction.RESPONSE, long) }
        val config = ChatConfig(maxResponseChars = 40)

        val decision = engine(provider, config).decide(context(), {}) as ResponseDecision.FullResponse

        assertTrue("实际长度 ${decision.text.length}", decision.text.length <= 41)
    }

    @Test
    fun `裁剪会优先在句末标点处断开`() {
        val chatEngine = engine(MockLlmProvider(), ChatConfig(maxResponseChars = 20))

        val shortened = chatEngine.shorten("第一句话。第二句话。第三句话很长很长很长。")

        assertEquals("第一句话。第二句话。", shortened)
    }

    @Test
    fun `没有句末标点时硬截并补省略号`() {
        val chatEngine = engine(MockLlmProvider(), ChatConfig(maxResponseChars = 10))

        val shortened = chatEngine.shorten("一二三四五六七八九十十一十二十三")

        assertTrue(shortened.endsWith("……"))
        assertTrue(shortened.length <= 12)
    }

    @Test
    fun `短回复不会被改动`() {
        val chatEngine = engine(MockLlmProvider())

        assertEquals("嗯嗯。", chatEngine.shorten("嗯嗯。"))
    }

    // -----------------------------------------------------------------------
    // Prompt 组装（方案 §28 / §32）
    // -----------------------------------------------------------------------

    @Test
    fun `请求里带上系统规则与当前这句话`() = runBlocking {
        val provider = MockLlmProvider().apply { enqueue(ResponseAction.BACKCHANNEL, "嗯嗯。") }

        engine(provider).decide(context("我喜欢恐龙"), {})

        val request = provider.requests.single()
        assertTrue("系统 Prompt 应包含 §28 的规则", request.systemPrompt.contains("不要每句话都回复"))
        assertTrue("用户 Prompt 应包含当前这句", request.userPrompt.contains("我喜欢恐龙"))
        assertEquals("session_test", request.sessionId)
        assertTrue("turnId 应递增", request.turnId > 0)
    }

    @Test
    fun `每轮的 turnId 都不同`() = runBlocking {
        val provider = MockLlmProvider().apply {
            enqueue(ResponseAction.BACKCHANNEL, "嗯")
            enqueue(ResponseAction.BACKCHANNEL, "哦")
        }
        val chatEngine = engine(provider)

        chatEngine.decide(context(), {})
        chatEngine.decide(context(), {})

        val ids = provider.requests.map { it.turnId }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `历史消息会进入用户 Prompt`() = runBlocking {
        val provider = MockLlmProvider().apply { enqueue(ResponseAction.BACKCHANNEL, "嗯") }
        val withHistory = ConversationContext(
            recentMessages = listOf(
                ChatMessage(Role.CHILD, "我喜欢恐龙", 1L),
                ChatMessage(Role.AI, "恐龙很酷呢", 2L),
            ),
            currentText = "我今天去博物馆了",
            childProfile = null,
            sessionSummary = null,
            timestamp = 3L,
            sessionId = "s1",
        )

        engine(provider).decide(withHistory, {})

        val userPrompt = provider.requests.single().userPrompt
        assertTrue(userPrompt.contains("小朋友：我喜欢恐龙"))
        assertTrue(userPrompt.contains("AI：恐龙很酷呢"))
    }

    // -----------------------------------------------------------------------
    // 流式：边生成边交句子（早启动 TTS 的地基）
    // -----------------------------------------------------------------------

    /**
     * 会**逐句**吐、并且每句之间有间隔的假 provider。
     *
     * 用它才能验证「第一句是在 `decide` 返回**之前**交出去的」——
     * [MockLlmProvider] 是一次性吐完的，时间上分不出来，
     * 于是「提前」这件事根本测不到。
     */
    private class StreamingLlmProvider(
        private val sentences: List<String>,
        private val gapMs: Long = 0,
        private val failure: LlmResult? = null,
    ) : LlmProvider {

        override val name: String = "streaming"

        override suspend fun decide(
            request: LlmRequest,
            onSentence: (String) -> Unit,
        ): LlmResult {
            sentences.forEachIndexed { index, sentence ->
                onSentence(sentence)
                if (index < sentences.lastIndex && gapMs > 0) delay(gapMs)
            }
            return failure ?: LlmResult.Success(
                LlmDecisionPayload(action = "resp", text = sentences.joinToString("")),
            )
        }
    }

    @Test
    fun `第一句是在 decide 返回之前交出去的`() = runBlocking {
        val provider = StreamingLlmProvider(listOf("恐龙很大。", "它们吃植物。"), gapMs = 60)
        val chatEngine = engine(provider)

        val delivered = mutableListOf<String>()
        var returned = false

        chatEngine.decide(context()) { sentence ->
            delivered += sentence
            if (delivered.size == 1) {
                assertFalse(
                    "第一句到位时 decide 还没返回 —— 这正是流式省下来的那段时间",
                    returned,
                )
            }
        }
        returned = true

        assertEquals(listOf("恐龙很大。", "它们吃植物。"), delivered)
    }

    @Test
    fun `超过长度上限的句子不再交出去`() = runBlocking {
        // `maxResponseChars` 是对话策略（方案 §99 要求 7），卡在这一层而不是引擎侧 ——
        // 引擎不该知道「一句话最长多少字」。
        val provider = StreamingLlmProvider(List(6) { "第${it}句话。" })
        val chatEngine = engine(provider, ChatConfig(maxResponseChars = 20))

        val delivered = mutableListOf<String>()
        chatEngine.decide(context()) { delivered += it }

        val spoken = delivered.joinToString("")
        assertTrue("至少要交出去一句，否则孩子听到的是沉默", spoken.isNotEmpty())
        assertTrue("说出去的不能超过上限（实际 $spoken）", spoken.length <= 20)
    }

    @Test
    fun `超时前已经说出去的句子不会被兜底话术盖过去`() = runBlocking {
        val provider = StreamingLlmProvider(
            listOf("恐龙很大。", "它们吃植物。"),
            gapMs = 500,
        )
        val chatEngine = engine(provider, ChatConfig(timeoutMs = 200))

        val delivered = mutableListOf<String>()
        val decision = chatEngine.decide(context()) { delivered += it }

        assertEquals(listOf("恐龙很大。"), delivered)
        assertEquals(
            "已经说出去半句了，再补一句「嗯，我想听你继续说。」就是前言不搭后语",
            "恐龙很大。",
            decision.text,
        )
    }

    @Test
    fun `失败前已经说出去的句子不会被当成「没说话」`() = runBlocking {
        val provider = StreamingLlmProvider(
            listOf("恐龙很大。"),
            failure = LlmResult.Failure(EngineError.NetworkUnavailable, "断了"),
        )
        val chatEngine = engine(provider)

        val delivered = mutableListOf<String>()
        val decision = chatEngine.decide(context()) { delivered += it }

        assertEquals(listOf("恐龙很大。"), delivered)
        assertEquals(
            "返回 Silent 的话，孩子耳朵里响着那句话、对话历史里却是一片空白",
            "恐龙很大。",
            decision.text,
        )
        assertTrue(
            "失败仍然要报出来（降级横幅靠它），不能因为说了半句就当成功",
            chatEngine.outcome.value is ChatOutcome.Failed,
        )
    }
}
