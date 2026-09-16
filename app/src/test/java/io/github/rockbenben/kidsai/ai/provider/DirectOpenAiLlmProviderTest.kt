package io.github.rockbenben.kidsai.ai.provider

import io.github.rockbenben.kidsai.ai.LlmRequest
import io.github.rockbenben.kidsai.ai.LlmResult
import io.github.rockbenben.kidsai.util.EngineError
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 客户端**直连** LLM 供应商（用户自己填密钥的那条路）。
 *
 * 这里用 MockWebServer 真跑 HTTP，而不是替换掉 OkHttp ——
 * 要验的正是「请求体长什么样、请求头带没带、400 之后有没有重试」，
 * 那些东西替换掉 HTTP 层就看不见了。
 */
class DirectOpenAiLlmProviderTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun config(
        apiKey: String = "sk-test",
        model: String = "deepseek-flash",
        providerId: String = "deepseek",
    ) = LlmRuntimeConfig(
        providerId = providerId,
        endpoint = server.url("/chat/completions").toString(),
        model = model,
        apiKey = apiKey,
    )

    private fun provider(cfg: LlmRuntimeConfig?) =
        DirectOpenAiLlmProvider(configProvider = { cfg })

    private fun request() = LlmRequest(
        sessionId = "s1",
        systemPrompt = "你是给 4~6 岁孩子聊天的伙伴。",
        userPrompt = "孩子刚刚说：为什么天空是蓝色的？",
        turnId = 1,
    )

    /** 一个标准的 OpenAI 兼容响应。 */
    /**
     * 成功响应 —— **SSE 流式**，因为那现在是主路径。
     *
     * ## ⚠️ 这个助手在 2026-09-18 从「一整段 JSON」改成了「SSE 流」
     *
     * 因为提供者现在**先发流式请求**。助手还回 JSON 的话，
     * 提供者会走「不是 SSE → 退回非流式」那条路 —— 于是每个用例都要
     * 排两次响应，而失败信息会指向「第二次请求没响应」，与真实原因无关。
     *
     * 改成 SSE 之后，三十多条用例**只改这一处**就跟上了真实协议 ✓。
     */
    private fun okResponse(content: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("content-type", "text/event-stream")
        .setBody(sseBody(content))

    /** **非流式**响应 —— 只在测「服务端不支持 stream 时退回」时用。 */
    private fun jsonOkResponse(content: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("content-type", "application/json")
        .setBody("""{"choices":[{"message":{"role":"assistant","content":${quote(content)}}}]}""")

    /**
     * 把一段内容切成 SSE。
     *
     * ⚠️ 切的是**内容**，然后每块**单独做 JSON 转义** ——
     * 不能直接按字符切已经转义好的 JSON：那样会把转义序列从中间切开，
     * 于是那一行不是合法 JSON，被当成坏行丢掉（一个 delta 悄悄消失）。
     *
     * 按 8 个字切是为了让 JSON 结构本身也被切开（`{"action":"resp` + `onse"...`）——
     * 那正是真机上的样子，也正是 `StreamingTextExtractor` 要处理的。
     */
    private fun sseBody(content: String, chunkSize: Int = 8): String = buildString {
        // 流式的第一块通常只有 role、没有 content。
        append("""data: {"choices":[{"delta":{"role":"assistant"}}]}""").append("\n\n")
        content.chunked(chunkSize).forEach { chunk ->
            append("""data: {"choices":[{"delta":{"content":${quote(chunk)}}}]}""").append("\n\n")
        }
        append("data: [DONE]").append("\n\n")
    }

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    // -----------------------------------------------------------------------
    // 未配置
    // -----------------------------------------------------------------------

    @Test
    fun `没有配置时返回 Unavailable，而不是失败`() = runBlocking {
        // 「还没配」和「配了但坏了」是两件事：前者是正常状态，
        // 本地 VAD / TurnDetector 照常工作，只是 AI 不开口。
        val result = provider(null).decide(request())

        assertEquals(LlmResult.Unavailable, result)
    }

    @Test
    fun `要密钥的供应商没填密钥时返回 Unavailable，且不发请求`() = runBlocking {
        val result = provider(config(apiKey = "")).decide(request())

        assertEquals(LlmResult.Unavailable, result)
        assertEquals("不该发出任何请求", 0, server.requestCount)
    }

    @Test
    fun `本地推理不需要密钥也能发请求`() = runBlocking {
        server.enqueue(okResponse("""{"action":"silent"}"""))

        val cfg = config(apiKey = "", providerId = "custom").copy(model = "qwen3:8b")
        val result = provider(cfg).decide(request())

        assertTrue("本地推理不该因为没密钥就被判定不可用", result is LlmResult.Success)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `endpoint 为空时不可用`() = runBlocking {
        val cfg = config().copy(endpoint = "")

        assertEquals(LlmResult.Unavailable, provider(cfg).decide(request()))
        assertEquals(0, server.requestCount)
    }

    // -----------------------------------------------------------------------
    // 正常路径
    // -----------------------------------------------------------------------

    @Test
    fun `解析出决策与文本`() = runBlocking {
        server.enqueue(okResponse("""{"action":"question","text":"后来呢？","emotion":"curious"}"""))

        val result = provider(config()).decide(request())

        assertTrue("应当成功，实际 $result", result is LlmResult.Success)
        val payload = (result as LlmResult.Success).payload
        assertEquals("question", payload.action)
        assertEquals("后来呢？", payload.text)
    }

    @Test
    fun `请求头带 Bearer 密钥，请求体带模型与两条消息`() = runBlocking {
        server.enqueue(okResponse("""{"action":"silent"}"""))

        provider(config()).decide(request())

        val recorded = server.takeRequest()
        assertEquals("Bearer sk-test", recorded.getHeader("authorization"))

        val body = recorded.body.readUtf8()
        assertTrue("请求体里要有模型名：$body", body.contains("deepseek-flash"))
        assertTrue("要有 system 消息：$body", body.contains("你是给 4~6 岁孩子聊天的伙伴"))
        assertTrue("要有 user 消息：$body", body.contains("为什么天空是蓝色的"))
    }

    @Test
    fun `默认不发 temperature —— 推理模型会拒绝非默认值`() = runBlocking {
        // 这不是防御性编程：OpenAI 的推理模型对非默认 temperature 直接返回 400
        // （"Only the default (1) value is supported"）。不发给服务端，让它用自己的默认值。
        server.enqueue(okResponse("""{"action":"silent"}"""))

        provider(config()).decide(request())

        val body = server.takeRequest().body.readUtf8()
        assertFalse("不该出现 temperature：$body", body.contains("temperature"))
    }

    @Test
    fun `不发 max_tokens —— OpenAI 的新模型会 400，推理模型还会被它截断`() = runBlocking {
        // ## 这条守的是「选 OpenAI 必然失败」
        //
        // 原来这里发的是 `max_tokens: 200`，它有两个问题：
        //
        // ① OpenAI 的 GPT-5 / o 系列**拒绝**这个参数
        //    （"Unsupported parameter: 'max_tokens' ... Use 'max_completion_tokens' instead"）。
        //    而 400 的重试只去掉 `response_format`，所以重试仍然 400 ——
        //    那条路彻底不通，而目录里 OpenAI 的默认模型就是 gpt-5.6-luna。
        //
        // ② 推理模型把**推理 token 也算进 max_tokens** —— 200 个可能全被推理吃掉，
        //    于是 JSON 被截断 → 解析失败 → 回退成 SILENT → **AI 一声不响**。
        //    而「AI 不说话」在界面上与「它决定不说」长得一模一样。
        //
        // 去掉它是安全的：回复长度本来就有客户端硬约束（方案 §99 要求 7）。
        server.enqueue(okResponse("""{"action":"silent"}"""))

        provider(config()).decide(request())

        val body = server.takeRequest().body.readUtf8()
        assertFalse("不该出现 max_tokens：$body", body.contains("max_tokens"))
        assertFalse(
            "也不该换成 max_completion_tokens —— 老一些的 OpenAI 兼容接口不认识它",
            body.contains("max_completion_tokens"),
        )
    }

    @Test
    fun `会把模型输出通过 onDelta 交出去，供 TTS 提前开始合成`() = runBlocking {
        server.enqueue(okResponse("""{"action":"response","text":"因为蓝光最容易被弹开。"}"""))

        val deltas = mutableListOf<String>()
        provider(config()).decide(request()) { deltas += it }

        assertEquals(listOf("因为蓝光最容易被弹开。"), deltas)
    }

    @Test
    fun `模型名用的是用户配置的那个，不是目录里的默认值`() = runBlocking {
        // 用户可能填了一个目录里没有的新模型名 —— 必须原样发出去。
        server.enqueue(okResponse("""{"action":"silent"}"""))

        provider(config(model = "某个刚发布的新模型")).decide(request())

        val body = server.takeRequest().body.readUtf8()
        assertTrue("应当用用户填的模型名：$body", body.contains("某个刚发布的新模型"))
    }

    // -----------------------------------------------------------------------
    // 厂商差异：response_format
    // -----------------------------------------------------------------------

    @Test
    fun `第一次请求带 response_format`() = runBlocking {
        server.enqueue(okResponse("""{"action":"silent"}"""))

        provider(config()).decide(request())

        val body = server.takeRequest().body.readUtf8()
        assertTrue("带上它模型更可能直接吐合法 JSON：$body", body.contains("response_format"))
    }

    @Test
    fun `400 时会去掉 response_format 重试一次`() = runBlocking {
        // 真实存在的厂商差异：不是所有 OpenAI 兼容接口都支持 response_format，
        // 不支持时返回 400。用户看到的现象会是「配好了但 AI 一直不回」。
        //
        // ⚠️ 三次请求（2026-09-18 起）：
        // ```text
        // ① 流式 + response_format   → 400（这家不认 response_format）
        // ② 非流式 + response_format → 400（退回非流式再试一次）
        // ③ 非流式 + 去掉它          → 成功
        // ```
        // 第二次是新增的：提供者现在**先发流式请求**，失败且「值得退回」时
        // 才走非流式。所以这里要排三次响应 —— 而这正是真机上会发生的顺序。
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"response_format is not supported"}}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"response_format is not supported"}}"""))
        server.enqueue(jsonOkResponse("""{"action":"question","text":"然后呢？"}"""))

        val result = provider(config()).decide(request())

        assertTrue("重试应当成功，实际 $result", result is LlmResult.Success)
        assertEquals(3, server.requestCount)

        val first = server.takeRequest().body.readUtf8()
        val second = server.takeRequest().body.readUtf8()
        val third = server.takeRequest().body.readUtf8()
        assertTrue("第一次带 response_format：$first", first.contains("response_format"))
        assertTrue("第一次还要带 stream：$first", first.contains("\"stream\""))
        assertTrue("第二次（退回非流式）仍带 response_format：$second", second.contains("response_format"))
        assertFalse("退回之后不该再带 stream：$second", second.contains("\"stream\""))
        assertFalse("第三次必须去掉 response_format，否则还是 400：$third", third.contains("response_format"))
        assertTrue("但模型与消息要保留：$third", third.contains("deepseek-flash"))
    }

    @Test
    fun `400 重试也失败时如实报失败，不无限重试`() = runBlocking {
        // 三次：流式 + fmt、非流式 + fmt、非流式不带 fmt —— 见上一条的说明。
        server.enqueue(MockResponse().setResponseCode(400).setBody("bad request"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("still bad"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("still bad"))

        val result = provider(config()).decide(request())

        assertTrue("应当失败，实际 $result", result is LlmResult.Failure)
        // ⚠️ 三次（2026-09-18 起）：流式 + fmt、非流式 + fmt、非流式不带 fmt。
        // 「不无限重试」这条断言仍然成立 —— 它守的是「不要反复试同一个请求」。
        assertEquals("最多三次（流式一次、退回后带 fmt 一次、不带 fmt 一次）", 3, server.requestCount)
    }

    // -----------------------------------------------------------------------
    // 错误路径
    // -----------------------------------------------------------------------

    @Test
    fun `401 报「密钥不对」，而不是笼统的失败`() = runBlocking {
        // ⚠️ 这一条断言的是**错误类型**，不只是「失败了」。
        //
        // 原来只断言 `is LlmResult.Failure` —— 而 `failure()` 当时把**所有** HTTP
        // 错误都标成 `EngineError.LlmTimeout`，所以这个 bug 一直没被发现。
        // 后果很具体：密钥填错（BYO-key 的 App 里最可能犯的错）被报成「超时」，
        // 而超时的用户文案是「嗯，我想听你继续说。」—— 一句给孩子听的兜底话术。
        // 用户得到的唯一线索是一句莫名其妙的话。
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid api key"}"""))

        val result = provider(config()).decide(request())

        assertTrue("密钥错应当报失败，实际 $result", result is LlmResult.Failure)
        assertEquals(
            "密钥错必须是「密钥不对」这一类，否则用户不知道该去改什么",
            EngineError.AuthFailed,
            (result as LlmResult.Failure).error,
        )
    }

    @Test
    fun `403 也算密钥或权限问题`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("forbidden"))

        val result = provider(config()).decide(request())

        assertEquals(
            EngineError.AuthFailed,
            (result as LlmResult.Failure).error,
        )
    }

    @Test
    fun `429 报「额度用完或太频繁」，而不是超时`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("rate limited"))

        val result = provider(config()).decide(request())

        assertTrue(result is LlmResult.Failure)
        assertEquals(
            "429 要指向额度/频率，那和「超时」的排查方向完全不同",
            EngineError.QuotaExceeded,
            (result as LlmResult.Failure).error,
        )
    }

    @Test
    fun `5xx 报未知错误并带上状态码 —— 不能冒充超时`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setBody("service unavailable"))

        val result = provider(config()).decide(request())

        assertTrue(result is LlmResult.Failure)
        val error = (result as LlmResult.Failure).error
        assertTrue(
            "5xx 是服务端问题，不该被标成超时，实际 $error",
            error !is EngineError.LlmTimeout && error != EngineError.AuthFailed,
        )
        assertTrue("要带上状态码，方便用户/开发者判断，实际 $error", error.toString().contains("503"))
    }

    @Test
    fun `响应不是 JSON 时按不回复处理，不报失败`() = runBlocking {
        // 上游返回一段 HTML（网关错误页）时，最安全的做法是安静地不回复，
        // 而不是把异常往上抛 —— 孩子那边只该看到「AI 没说话」，不是崩溃。
        // ⚠️ 走 **SSE**（真实路径），只是内容是一段 HTML。
        // 原来这里直接排了一个 `application/json` 的 HTML 响应 ——
        // 那现在会先被判成「不是 SSE」而退回非流式，于是要排两次响应，
        // 与这条用例想验的东西（内容解析不出来时静默）无关。
        server.enqueue(okResponse("<html>502</html>"))

        val result = provider(config()).decide(request())

        assertTrue("应当当作成功但不回复，实际 $result", result is LlmResult.Success)
        assertEquals("silent", (result as LlmResult.Success).payload.action)
    }

    @Test
    fun `服务端不支持 stream 时会退回非流式`() = runBlocking {
        // ## 这条守的是一个**真实存在的兼容性**
        //
        // 有些 OpenAI 兼容服务端不认 `stream: true`，会回一段普通 JSON。
        // 按 SSE 去读的话一行都认不出来 → 累积出**空内容** → 解析不出决策
        // → **AI 一句话都不说**，而日志里只有一行「响应里没有内容」。
        //
        // 所以提供者要能识别「这不是 SSE」并退回。
        // 排**两次**同一种响应：一家不认 `stream` 的服务端，
        // 对两次请求（带 stream / 不带）都会回普通 JSON。
        server.enqueue(jsonOkResponse("""{"action":"question","text":"后来呢？"}"""))
        server.enqueue(jsonOkResponse("""{"action":"question","text":"后来呢？"}"""))

        val result = provider(config()).decide(request())

        assertTrue("退回之后应当成功，实际 $result", result is LlmResult.Success)
        assertEquals("question", (result as LlmResult.Success).payload.action)
        assertEquals(2, server.requestCount)

        val first = server.takeRequest().body.readUtf8()
        val second = server.takeRequest().body.readUtf8()
        assertTrue("第一次是流式：$first", first.contains("\"stream\""))
        assertFalse("退回之后不该再带 stream：$second", second.contains("\"stream\""))
    }

    @Test
    fun `模型输出解析不出决策时也按不回复处理`() = runBlocking {
        // 方案 §29：宁可沉默，也不要拿着半成品去回复孩子。
        server.enqueue(okResponse("我觉得这个问题很难，我们下次再聊吧"))

        val result = provider(config()).decide(request())

        assertEquals("silent", (result as LlmResult.Success).payload.action)
    }

    @Test
    fun `模型输出是 markdown 代码块包裹的 JSON 时也能解析`() = runBlocking {
        server.enqueue(okResponse("```json\n{\"action\":\"backchannel\",\"text\":\"嗯嗯。\"}\n```"))

        val result = provider(config()).decide(request())

        assertEquals("backchannel", (result as LlmResult.Success).payload.action)
    }

    @Test
    fun `内容为空时按不回复处理`() = runBlocking {
        server.enqueue(okResponse(""))

        val result = provider(config()).decide(request())

        assertEquals("silent", (result as LlmResult.Success).payload.action)
    }

    @Test
    fun `地址不合法时返回失败，不抛异常`() = runBlocking {
        val cfg = config().copy(endpoint = "这不是一个地址")

        val result = provider(cfg).decide(request())

        assertTrue("应当失败，实际 $result", result is LlmResult.Failure)
        assertEquals(EngineError.NetworkUnavailable, (result as LlmResult.Failure).error)
    }

    // -----------------------------------------------------------------------
    // 运行时配置
    // -----------------------------------------------------------------------

    @Test
    fun `每次调用都重新读配置 —— 用户在设置里改完立刻生效`() = runBlocking {
        // 构造时快照的话，改完密钥必须重启 App 才生效，而且不会有任何提示。
        var current = config(apiKey = "")
        val provider = DirectOpenAiLlmProvider(configProvider = { current })

        assertEquals(LlmResult.Unavailable, provider.decide(request()))

        server.enqueue(okResponse("""{"action":"silent"}"""))
        current = config(apiKey = "sk-filled-later")

        val after = provider.decide(request())
        assertTrue("改完配置后应当能成功，实际 $after", after is LlmResult.Success)
        assertEquals("Bearer sk-filled-later", server.takeRequest().getHeader("authorization"))
    }

    @Test
    fun `name 会反映当前供应商与模型，方便调试面板显示`() = runBlocking {
        // 模型名必须在里面。只写 `direct:deepseek` 的话，用户在
        // 「高级 → 模型名」里改完**看不出实际用的是哪个模型** ——
        // 而这正是他要排查的事（「我改了模型怎么没生效」）。
        //
        // 这里刻意断言整个字符串（而不是 `contains`）：名字的格式本身
        // 是调试面板那一行显示什么的一部分，改格式就该有人看一眼。
        assertEquals("direct:deepseek · deepseek-flash", provider(config()).name)
        assertEquals("direct:unconfigured", provider(null).name)
    }

    @Test
    fun `用户覆盖模型名之后，name 跟着变`() = runBlocking {
        // 与上一条配对。缺了它的话，name 写死目录里的默认模型名也能过 ——
        // 而用户覆盖过模型名时，面板就会显示一个**错的**模型。
        val overridden = provider(config(model = "deepseek-reasoner"))

        assertEquals("direct:deepseek · deepseek-reasoner", overridden.name)
    }
    // -----------------------------------------------------------------------
    // 密钥里的非法字符
    //
    // 这一组来自一个**真实撞到的 bug**：测试里用了一个含中文的密钥，
    // OkHttp 抛 `Unexpected char 0x540e in authorization value`，
    // 而当时的兜底文案是「地址不合法」—— 用户会跑去查地址，方向完全错了。
    //
    // 真实场景很常见：从中文网页复制密钥时会带上全角空格或中文标点。
    // -----------------------------------------------------------------------

    @Test
    fun `密钥里有非 ASCII 字符时给出能照做的提示，而不是「地址不合法」`() = runBlocking {
        val result = provider(config(apiKey = "sk-后来填的")).decide(request())

        assertTrue("应当失败，实际 $result", result is LlmResult.Failure)
        val message = (result as LlmResult.Failure).message
        assertTrue("要说清是密钥的问题：$message", message.contains("密钥"))
        assertTrue("要指出是非法字符：$message", message.contains("非法字符"))
        assertTrue("要给出可能的原因：$message", message.contains("复制"))
        assertFalse("不该甩锅给地址：$message", message.contains("地址不合法"))
        assertEquals("拦在本地，不该发出请求", 0, server.requestCount)
    }

    @Test
    fun `密钥首尾的空格会被自动去掉，而不是报错`() = runBlocking {
        // 粘贴时带上空格是最常见的一种，而且它在界面上**看不见**。
        //
        // 但这是**我们替他修得好**的问题 —— 报错只会变成误报，
        // 让用户以为自己的密钥是错的，然后去重新申请一个。
        // 所以这里直接 trim 掉，请求照发。
        server.enqueue(okResponse("""{"action":"silent"}"""))

        val result = provider(config(apiKey = "  sk-abc  ")).decide(request())

        assertTrue("带空格的密钥应当被修好而不是报错，实际 $result", result is LlmResult.Success)
        assertEquals(
            "发出去的密钥必须是去掉空格后的",
            "Bearer sk-abc",
            server.takeRequest().getHeader("authorization"),
        )
    }

    @Test
    fun `密钥里的空格不会被误报为非法字符`() {
        // 空格是 ASCII，不该走「非法字符」那条分支。
        assertNull(DirectOpenAiLlmProvider.apiKeyProblem("  sk-abc  "))
    }

    @Test
    fun `正常的密钥不会被误判`() {
        assertNull(DirectOpenAiLlmProvider.apiKeyProblem("sk-1234567890abcdef"))
        assertNull(DirectOpenAiLlmProvider.apiKeyProblem("gsk_AbC-123_x"))
        assertNull("空密钥交给 usable 判断，不算非法", DirectOpenAiLlmProvider.apiKeyProblem(""))
    }

    @Test
    fun `全角空格与中文标点都会被认出来`() {
        assertNotNull(DirectOpenAiLlmProvider.apiKeyProblem("sk-abc\u3000def"))
        assertNotNull(DirectOpenAiLlmProvider.apiKeyProblem("sk-abc，def"))
    }

}
