package io.github.rockbenben.kidsai.asr

import java.util.concurrent.CopyOnWriteArrayList
import io.github.rockbenben.kidsai.network.MessageType
import io.github.rockbenben.kidsai.network.NetworkState
import io.github.rockbenben.kidsai.network.WsFrame
import io.github.rockbenben.kidsai.testutil.FakeWebSocketClient
import io.github.rockbenben.kidsai.testutil.awaitUntil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * WebSocket 上的 ASR 传输层（方案 §39 / §40 / §97）。
 *
 * 重点验证协议时序与「坏消息不能崩」：
 * ```text
 * connect → session.start
 * begin   → audio.start
 *         → 二进制 PCM 帧
 * end     → audio.end
 * ```
 */
class RemoteAsrProviderTest {

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun providerWith(client: FakeWebSocketClient) = RemoteAsrProvider(client, scope)

    // -----------------------------------------------------------------------
    // 连接
    // -----------------------------------------------------------------------

    @Test
    fun `open 会连接并进入 Connecting`() = runBlocking {
        val client = FakeWebSocketClient(autoConnect = false)
        val provider = providerWith(client)

        provider.open("session_test")

        assertEquals(listOf("session_test"), client.connectedSessions)
        assertEquals(AsrState.Connecting, provider.state.value)
    }

    @Test
    fun `连接成功后发 session_start 并进入 Ready`() = runBlocking {
        val client = FakeWebSocketClient(autoConnect = true)
        val provider = providerWith(client)

        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        val sessionStart = client.sentEnvelopes.firstOrNull { it.type == MessageType.SESSION_START }
        assertNotNull("应发出 session.start", sessionStart)
        assertEquals("session_test", sessionStart!!.sessionId)
    }

    @Test
    fun `连接失败会映射为 Failed`() = runBlocking {
        val client = FakeWebSocketClient(autoConnect = false)
        val provider = providerWith(client)

        provider.open("session_test")
        client.setNetworkState(NetworkState.FAILED)

        awaitUntil { provider.state.value is AsrState.Failed }
        assertTrue((provider.state.value as AsrState.Failed).message.isNotBlank())
    }

    @Test
    fun `重连中会映射为 Connecting`() = runBlocking {
        val client = FakeWebSocketClient(autoConnect = true)
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        client.setNetworkState(NetworkState.RECONNECTING)

        awaitUntil { provider.state.value == AsrState.Connecting }
    }

    @Test
    fun `未配置服务器地址会映射为 Failed，并给出可照做的提示`() = runBlocking {
        // 这条曾经退化成 Idle —— 而 Idle 在界面上就是「一切正常」。
        // 于是「没配后端地址」表现成「App 正常但说什么都没反应」，
        // 用户只会得出「AI 坏了」这个错误结论。
        val client = FakeWebSocketClient(autoConnect = false)
        val provider = providerWith(client)

        provider.open("session_test")
        client.setNetworkState(NetworkState.NOT_CONFIGURED)

        awaitUntil { provider.state.value is AsrState.Failed }
        val message = (provider.state.value as AsrState.Failed).message
        assertTrue(
            "提示必须告诉用户去哪儿改，实际是：「$message」",
            message.contains("设置"),
        )
    }

    @Test
    fun `未配置不会被当成 Idle`() = runBlocking {
        val client = FakeWebSocketClient(autoConnect = false)
        val provider = providerWith(client)

        provider.open("session_test")
        client.setNetworkState(NetworkState.NOT_CONFIGURED)

        awaitUntil { provider.state.value is AsrState.Failed }
        assertTrue(
            "NOT_CONFIGURED 不该退化成 Idle（Idle 在界面上等于一切正常）",
            provider.state.value != AsrState.Idle,
        )
    }

    // -----------------------------------------------------------------------
    // 上行时序
    // -----------------------------------------------------------------------

    @Test
    fun `beginUtterance 发出 audio_start 并声明音频格式`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        provider.beginUtterance()

        val audioStart = client.sentEnvelopes.firstOrNull { it.type == MessageType.AUDIO_START }
        assertNotNull("应发出 audio.start", audioStart)
        assertEquals(16_000, audioStart!!.sampleRateHz)
        assertEquals(1, audioStart.channels)
        assertEquals("pcm_s16le", audioStart.encoding)
    }

    @Test
    fun `sendAudio 走二进制帧而不是 JSON`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        provider.beginUtterance()
        provider.sendAudio(ByteArray(1024) { 7 })

        assertEquals(1, client.sentAudio.size)
        assertEquals(1024, client.sentAudio[0].size)
        // 音频不应该被塞进 JSON（方案 §40）
        assertTrue(
            "音频不应出现在 JSON 消息里",
            client.sentEnvelopes.none { it.type == MessageType.AUDIO_CHUNK },
        )
    }

    @Test
    fun `endUtterance 发出 audio_end`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        provider.beginUtterance()
        provider.endUtterance()

        val types = client.sentEnvelopes.map { it.type }
        assertEquals(listOf(MessageType.SESSION_START, MessageType.AUDIO_START, MessageType.AUDIO_END), types)
    }

    @Test
    fun `未 begin 之前不会发音频`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        provider.sendAudio(ByteArray(1024))

        assertTrue(client.sentAudio.isEmpty())
    }

    @Test
    fun `连接不可用时送音频不会崩`() = runBlocking {
        val client = FakeWebSocketClient().apply { sendSucceeds = false }
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        provider.beginUtterance()
        provider.sendAudio(ByteArray(1024))

        assertTrue("发送失败时不应记录为已发送", client.sentAudio.isEmpty())
    }

    @Test
    fun `close 会关闭底层连接`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        provider.close()

        assertEquals(1, client.closeCount)
        assertEquals(AsrState.Idle, provider.state.value)
    }

    // -----------------------------------------------------------------------
    // 下行解析
    // -----------------------------------------------------------------------

    @Test
    fun `收到 speech_partial 产出非最终结果`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        val collected = CopyOnWriteArrayList<AsrResult>()
        val job = scope.launch { provider.results().collect { collected += it } }
        // 等订阅真正建立：provider.results() 是 SharedFlow 且没有 replay，
        // 订阅之前产生的结果会被直接丢掉。
        Thread.sleep(150)

        client.pushText("""{"type":"speech.partial","text":"我今天在","confidence":0.55}""")
        awaitUntil { collected.isNotEmpty() }

        assertEquals(1, collected.size)
        assertEquals("我今天在", collected[0].text)
        assertEquals(false, collected[0].isFinal)
        val confidence = collected[0].confidence
        assertNotNull("服务端给了置信度就该原样传下来", confidence)
        assertEquals(0.55f, confidence!!, 0.001f)
        job.cancel()
    }

    @Test
    fun `收到 speech_final 产出最终结果`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        val collected = CopyOnWriteArrayList<AsrResult>()
        val job = scope.launch { provider.results().collect { collected += it } }
        // 等订阅真正建立：provider.results() 是 SharedFlow 且没有 replay，
        // 订阅之前产生的结果会被直接丢掉。
        Thread.sleep(150)

        client.pushText("""{"type":"speech.final","text":"我今天在学校","confidence":0.93}""")
        awaitUntil { collected.isNotEmpty() }

        assertEquals(true, collected[0].isFinal)
        assertEquals("我今天在学校", collected[0].text)
        job.cancel()
    }

    @Test
    fun `收到 error 会把状态置为 Failed`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        client.pushText("""{"type":"error","code":"asr_unavailable","message":"识别服务不可用"}""")

        awaitUntil { provider.state.value is AsrState.Failed }
        assertEquals("识别服务不可用", (provider.state.value as AsrState.Failed).message)
    }

    @Test
    fun `别的层的报错不能算成识别失败`() = runBlocking {
        // ⚠️ 三个 `Remote*Provider`（ASR / LLM / TTS）**共用同一条 WebSocket**，
        // 每个都订阅了它的消息。照单全收的话，后端发一句 `llm_unavailable`
        // （用户的对话密钥填错了）会被显示成
        // ```text
        // 上游模型服务返回 HTTP 401 —— 孩子说的话识别不出来，AI 也不会有回复。
        // 可以在「设置 → 语音识别」里换一条路试试
        // ```
        // **归因和出路都指错了方向** —— 要改的是「设置 → AI 供应商」里的密钥。
        //
        // 这条用例只能这样验：**喂一条真的属于别层的 code**，
        // 断言状态**没有**变成 Failed。只测「asr_ 开头的那条会置 Failed」的话，
        // 把过滤整个删掉也照样绿。
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        val collected = CopyOnWriteArrayList<AsrResult>()
        val job = scope.launch { provider.results().collect { collected += it } }
        // 等订阅真正建立（`results()` 是 SharedFlow 且没有 replay）。
        Thread.sleep(150)

        client.pushText(
            """{"type":"error","code":"llm_unavailable","message":"上游模型服务返回 HTTP 401"}""",
        )
        // 再喂一条 TTS 的 —— 三个消费者里最容易漏掉的那一个
        client.pushText("""{"type":"error","code":"tts_failed","message":"合成失败"}""")

        // ⚠️ 用一条**能观察到效果**的消息当**栅栏**：它排在两条报错后面，
        // 同一条通道先进先出 —— 等它到了，就说明那两条已经被处理过了。
        // （不要用 `Thread.sleep` 碰运气，那是在赌调度顺序。）
        client.pushText("""{"type":"speech.final","text":"你好","confidence":0.9}""")
        awaitUntil { collected.isNotEmpty() }

        assertTrue(
            "别的层的报错不能把识别状态打成 Failed，实际：${provider.state.value}",
            provider.state.value !is AsrState.Failed,
        )
        job.cancel()
    }

    @Test
    fun `不相关的消息不会污染结果流`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        val collected = CopyOnWriteArrayList<AsrResult>()
        val job = scope.launch { provider.results().collect { collected += it } }
        // 等订阅真正建立：provider.results() 是 SharedFlow 且没有 replay，
        // 订阅之前产生的结果会被直接丢掉。
        Thread.sleep(150)

        client.pushText("""{"type":"session.started","sessionId":"session_test"}""")
        client.pushText("""{"type":"ai.response","text":"你好呀"}""")
        Thread.sleep(100)

        assertTrue("非识别类消息不应产出结果", collected.isEmpty())
        assertEquals(AsrState.Ready, provider.state.value)
        job.cancel()
    }

    @Test
    fun `下行二进制帧不会污染结果流`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        val collected = CopyOnWriteArrayList<AsrResult>()
        val job = scope.launch { provider.results().collect { collected += it } }
        // 等订阅真正建立：provider.results() 是 SharedFlow 且没有 replay，
        // 订阅之前产生的结果会被直接丢掉。
        Thread.sleep(150)

        client.pushFrame(WsFrame.Binary(ByteArray(2048)))
        Thread.sleep(100)

        assertTrue(collected.isEmpty())
        job.cancel()
    }

    @Test
    fun `识别结果缺少时间戳时会用本地计时兜底`() = runBlocking {
        val client = FakeWebSocketClient()
        val provider = providerWith(client)
        provider.open("session_test")
        awaitUntil { provider.state.value == AsrState.Ready }

        val collected = CopyOnWriteArrayList<AsrResult>()
        val job = scope.launch { provider.results().collect { collected += it } }
        // 等订阅真正建立：provider.results() 是 SharedFlow 且没有 replay，
        // 订阅之前产生的结果会被直接丢掉。
        Thread.sleep(150)

        provider.beginUtterance()
        Thread.sleep(30)
        client.pushText("""{"type":"speech.final","text":"你好"}""")
        awaitUntil { collected.isNotEmpty() }

        assertTrue("endTimeMs 应由本地计时补齐", collected[0].endTimeMs > 0)
        job.cancel()
    }
}
